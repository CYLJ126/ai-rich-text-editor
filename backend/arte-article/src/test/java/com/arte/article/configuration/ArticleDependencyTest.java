package com.arte.article.configuration;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;

import javax.xml.parsers.DocumentBuilderFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class ArticleDependencyTest {

    @Test
    void reactorAndSourceImportsKeepArticleBetweenAppAndAi() throws Exception {
        assertTrue(arteDependencies(Path.of("../arte-app/pom.xml")).contains("arte-article"));
        Set<String> articleDependencies = arteDependencies(Path.of("pom.xml"));
        assertTrue(articleDependencies.contains("arte-ai"));
        assertTrue(Set.of("arte-ai", "arte-core").containsAll(articleDependencies));
        assertEquals(Set.of("arte-core"), arteDependencies(Path.of("../arte-ai/pom.xml")));
        assertEquals(Set.of(), arteDependencies(Path.of("../arte-core/pom.xml")));

        Pattern app = Pattern.compile("(?m)^import\\s+(?:static\\s+)?com\\.arte\\.app\\.");
        Pattern infrastructureImports = Pattern.compile(
                "(?m)^import\\s+(?:static\\s+)?(?:org\\.(?:springframework|apache\\.ibatis|elasticsearch|redisson)|com\\.(?:arte\\.(?:ai|ainew)|qiniu|baomidou))\\.");
        try (var files = Files.walk(Path.of("src/main/java"))) {
            for (Path path : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String source = Files.readString(path);
                assertFalse(app.matcher(source).find(), path.toString());
                if (path.toString().contains("/pojo/") || path.toString().contains("/application/access/")) {
                    assertFalse(infrastructureImports.matcher(source).find(), path.toString());
                }
            }
        }
    }

    private static Set<String> arteDependencies(Path pom) throws Exception {
        var parser = DocumentBuilderFactory.newInstance().newDocumentBuilder();
        var nodes = parser.parse(pom.toFile()).getElementsByTagName("dependency");
        var result = new HashSet<String>();
        for (int i = 0; i < nodes.getLength(); i++) {
            var dep = (Element) nodes.item(i);
            if ("com.arte".equals(dep.getElementsByTagName("groupId").item(0).getTextContent().strip())) {
                result.add(dep.getElementsByTagName("artifactId").item(0).getTextContent().strip());
            }
        }
        return result;
    }
}
