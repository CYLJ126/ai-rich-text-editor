package com.arte.core.utils;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

class QRCodeUtilTest {

    @TempDir
    Path temporaryFolder;

    @Test
    void generateQRCode() throws Exception {
        var logo = temporaryFolder.resolve("logo.png");
        var output = temporaryFolder.resolve("qr.png");
        assertTrue(ImageIO.write(new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB), "png", logo.toFile()));

        QRCodeUtil.generateQrCode(logo.toFile(), output.toFile(), "https://example.com");

        assertTrue(Files.size(output) > 0);
    }
}
