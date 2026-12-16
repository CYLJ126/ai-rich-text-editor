package com.arte.article.configuration;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * 逐分片加密导入临时对象，在共用公开附件桶时保护归档和预览明文。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/16 ✾
 */
final class ArticleImportObjectCipher {
    static final int CHUNK_BYTES = 8 * 1024 * 1024;
    private static final byte[] MAGIC = {'A', 'I', 'M', '2'};
    private static final byte[] CONTEXT = "arte:article-import:object-key:v2".getBytes(StandardCharsets.UTF_8);
    private static final int NONCE_PREFIX_BYTES = 8;
    private static final int HEADER_BYTES = MAGIC.length + NONCE_PREFIX_BYTES;
    private static final int TAG_BYTES = 16;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final SecretKey rootKey;

    ArticleImportObjectCipher(String attachmentSecret) {
        rootKey = new SecretKeySpec(attachmentSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    ObjectCipher encrypt(String objectKey) throws IOException {
        byte[] prefix = new byte[NONCE_PREFIX_BYTES];
        RANDOM.nextBytes(prefix);
        return new ObjectCipher(derive(objectKey), prefix);
    }

    void decrypt(String objectKey, InputStream input, OutputStream output, long size) throws IOException {
        byte[] header = input.readNBytes(HEADER_BYTES);
        if (header.length != HEADER_BYTES || !Arrays.equals(MAGIC, 0, MAGIC.length, header, 0, MAGIC.length)) {
            throw new IOException("Invalid article import object header");
        }
        byte[] prefix = Arrays.copyOfRange(header, MAGIC.length, HEADER_BYTES);
        ObjectCipher decryptor = new ObjectCipher(derive(objectKey), prefix);
        long remaining = size;
        for (int part = 1; remaining > 0; part++) {
            int plainSize = (int) Math.min(CHUNK_BYTES, remaining);
            byte[] chunk = input.readNBytes(plainSize + TAG_BYTES);
            if (chunk.length != plainSize + TAG_BYTES) {
                throw new IOException("Truncated article import object");
            }
            output.write(decryptor.transform(Cipher.DECRYPT_MODE, part, chunk, chunk.length));
            remaining -= plainSize;
        }
        if (input.read() != -1) {
            throw new IOException("Article import object is larger than declared");
        }
    }

    static long encryptedSize(long size) {
        return HEADER_BYTES + size + Math.ceilDiv(size, CHUNK_BYTES) * TAG_BYTES;
    }

    private SecretKey derive(String objectKey) throws IOException {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(rootKey);
            mac.update(CONTEXT);
            mac.update((byte) 0);
            return new SecretKeySpec(mac.doFinal(objectKey.getBytes(StandardCharsets.UTF_8)), "AES");
        } catch (GeneralSecurityException failure) {
            throw new IOException("Unable to derive article import encryption key", failure);
        }
    }

    /** 单个对象的分片加密上下文，各分片使用不同的 GCM 随机数。 */
    record ObjectCipher(SecretKey key, byte[] noncePrefix) {
        byte[] seal(int part, byte[] plain, int size) throws IOException {
            byte[] encrypted = transform(Cipher.ENCRYPT_MODE, part, plain, size);
            if (part == 1) {
                return ByteBuffer.allocate(HEADER_BYTES + encrypted.length)
                        .put(MAGIC).put(noncePrefix).put(encrypted).array();
            }
            return encrypted;
        }

        private byte[] transform(int mode, int part, byte[] input, int size) throws IOException {
            try {
                byte[] nonce = ByteBuffer.allocate(NONCE_PREFIX_BYTES + Integer.BYTES)
                        .put(noncePrefix).putInt(part).array();
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(mode, key, new GCMParameterSpec(TAG_BYTES * Byte.SIZE, nonce));
                return cipher.doFinal(input, 0, size);
            } catch (GeneralSecurityException failure) {
                throw new IOException("Article import chunk could not be authenticated", failure);
            }
        }
    }
}
