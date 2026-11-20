package com.arte.article.application;

import com.arte.article.contract.ArticleContracts;
import com.arte.article.infrastructure.ArticleJdbcStore.Cursor;
import com.arte.core.application.platform.DefaultCommandExecutor;
import com.arte.core.pojo.platform.Scope;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * 记录跨空间文章列表的续读位置。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/11/11 20:44 ✾
 */
public final class ArticleFeedCursor {

    private static final long TTL_SECONDS = 600;
    private final SecureRandom random = new SecureRandom();
    private final SecretKeySpec key;

    public ArticleFeedCursor() {
        this(null);
    }

    public ArticleFeedCursor(String configuredKey) {
        byte[] bytes;
        if (configuredKey == null || configuredKey.isBlank()) {
            bytes = new byte[32];
            random.nextBytes(bytes);
        } else {
            bytes = Base64.getUrlDecoder().decode(configuredKey);
            if (bytes.length != 32) {
                throw new IllegalArgumentException("Article search cursor key must decode to 32 bytes");
            }
        }
        key = new SecretKeySpec(bytes, "AES");
    }

    public String encode(Cursor cursor, String subject, List<Scope> filters) {
        return encode(cursor.updatedAt().toString(), cursor.articleId(), subject, filters);
    }

    record ScoreCursor(double score, String articleId) {}

    String encodeScore(ScoreCursor cursor, String subject, List<Scope> filters) {
        return encode(Double.toString(cursor.score()), cursor.articleId(), subject, filters);
    }

    ScoreCursor decodeScore(String encoded, String subject, List<Scope> filters) {
        String[] fields = decodeFields(encoded, subject, filters);
        double score = Double.parseDouble(fields[0]);
        if (!Double.isFinite(score)) throw new IllegalArgumentException("invalid semantic cursor");
        return new ScoreCursor(score, fields[1]);
    }

    public String encodeAuthor(String author, String subject, List<Scope> filters) {
        String position = Base64.getUrlEncoder().encodeToString(author.getBytes(StandardCharsets.UTF_8));
        return encode(position, "author", subject, filters);
    }

    public String decodeAuthor(String encoded, String subject, List<Scope> filters) {
        if (encoded == null) return null;
        String[] fields = decodeFields(encoded, subject, filters);
        return new String(Base64.getUrlDecoder().decode(fields[0]), StandardCharsets.UTF_8);
    }

    public record CatalogCursor(boolean articles, String id) {
    }

    public String encodeCatalog(CatalogCursor cursor, String subject) {
        String position = (cursor.articles() ? "articles:" : "folders:") + cursor.id();
        return encode(position, "catalog", "detached-catalog:" + subject, List.of());
    }

    public CatalogCursor decodeCatalog(String encoded, String subject) {
        if (encoded == null) {
            return new CatalogCursor(false, "");
        }
        String[] fields = decodeFields(encoded, "detached-catalog:" + subject, List.of());
        return new CatalogCursor(fields[0].startsWith("articles:"), fields[0].substring(fields[0].indexOf(':') + 1));
    }

    private String encode(String position, String articleId, String subject, List<Scope> filters) {
        byte[] iv = new byte[12];
        random.nextBytes(iv);
        try {
            byte[] encrypted = cipher(Cipher.ENCRYPT_MODE, iv, subject, filters).doFinal(
                    (position + "\n" + articleId + "\n" + Instant.now().plusSeconds(TTL_SECONDS))
                            .getBytes(StandardCharsets.UTF_8));
            ByteBuffer value = ByteBuffer.allocate(iv.length + encrypted.length).put(iv).put(encrypted);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(value.array());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot create article cursor", e);
        }
    }

    public Cursor decode(String encoded, String subject, List<Scope> filters) {
        if (encoded == null) {
            return null;
        }
        String[] fields = decodeFields(encoded, subject, filters);
        return new Cursor(Instant.parse(fields[0]), fields[1]);
    }

    private String[] decodeFields(String encoded, String subject, List<Scope> filters) {
        try {
            if (encoded.length() > 4096) {
                throw new IllegalArgumentException("invalid cursor length");
            }
            ByteBuffer value = ByteBuffer.wrap(Base64.getUrlDecoder().decode(encoded));
            byte[] iv = new byte[12];
            value.get(iv);
            byte[] payload = new byte[value.remaining()];
            value.get(payload);
            String[] fields = new String(cipher(Cipher.DECRYPT_MODE, iv, subject, filters).doFinal(payload),
                    StandardCharsets.UTF_8).split("\n", -1);
            if (fields.length != 3 || !Instant.parse(fields[2]).isAfter(Instant.now())) {
                throw new IllegalArgumentException("invalid cursor");
            }
            ArticleContracts.resourceId(fields[1]);
            return fields;
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new IllegalArgumentException("文章列表游标已失效，请刷新");
        }
    }

    private Cipher cipher(int mode, byte[] iv, String subject, List<Scope> filters) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(128, iv));
        List<String> binding = new ArrayList<>();
        binding.add(subject);
        filters.forEach(scope -> {
            binding.add(scope.tenantId());
            binding.add(scope.workspaceId());
        });
        cipher.updateAAD(DefaultCommandExecutor.digest(binding).getBytes(StandardCharsets.US_ASCII));
        return cipher;
    }
}
