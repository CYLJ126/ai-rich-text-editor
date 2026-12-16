package com.arte.article.configuration;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 验证七牛导入对象的分片加密、格式校验和不同实例间的读取。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/16 ✾
 */
class ArticleImportObjectCipherTest {
    private static final String KEY = "article-import/v2/task/artifact/source.zip";
    private static final String CREDENTIAL = "attachment-secret-for-testing";

    @Test
    void encryptsAndAuthenticatesEveryChunk() throws IOException {
        byte[] first = new byte[ArticleImportObjectCipher.CHUNK_BYTES];
        new Random(1).nextBytes(first);
        byte[] last = "导入对象尾部分片".getBytes(StandardCharsets.UTF_8);
        ArticleImportObjectCipher writer = new ArticleImportObjectCipher(CREDENTIAL);
        ArticleImportObjectCipher.ObjectCipher encryptor = writer.encrypt(KEY);

        byte[] firstChunk = encryptor.seal(1, first, first.length);
        assertFalse(Arrays.equals(firstChunk, writer.encrypt(KEY).seal(1, first, first.length)));
        ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        encoded.write(firstChunk);
        encoded.write(encryptor.seal(2, last, last.length));
        byte[] object = encoded.toByteArray();
        int expected = first.length + last.length;
        assertEquals(ArticleImportObjectCipher.encryptedSize(expected), object.length);

        ArticleImportObjectCipher reader = new ArticleImportObjectCipher(CREDENTIAL);
        ByteArrayOutputStream plain = new ByteArrayOutputStream();
        reader.decrypt(KEY, new ByteArrayInputStream(object), plain, expected);
        byte[] decoded = plain.toByteArray();
        assertArrayEquals(first, Arrays.copyOf(decoded, first.length));
        assertArrayEquals(last, Arrays.copyOfRange(decoded, first.length, decoded.length));

        object[object.length - 1] ^= 1;
        assertThrows(IOException.class, () -> reader.decrypt(KEY, new ByteArrayInputStream(object), new ByteArrayOutputStream(), expected));
    }

    @Test
    void rejectsAnotherObjectKeyOrCredential() throws IOException {
        ArticleImportObjectCipher cipher = new ArticleImportObjectCipher(CREDENTIAL);
        byte[] body = {1, 2, 3};
        byte[] sealed = cipher.encrypt(KEY).seal(1, body, body.length);
        assertThrows(IOException.class, () -> cipher.decrypt(KEY + "-other",
                new ByteArrayInputStream(sealed), new ByteArrayOutputStream(), body.length));
        assertThrows(IOException.class, () -> new ArticleImportObjectCipher("other-secret").decrypt(KEY,
                new ByteArrayInputStream(sealed), new ByteArrayOutputStream(), body.length));
        assertThrows(IOException.class, () -> cipher.decrypt(KEY,
                new ByteArrayInputStream(Arrays.copyOf(sealed, sealed.length - 1)), new ByteArrayOutputStream(), body.length));
    }
}
