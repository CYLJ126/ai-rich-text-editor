package com.arte.app.platform.ai.image;

import javax.imageio.ImageReader;
import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.List;

/**
 * 按动画的混合和处置规则还原画布，按帧序号依次选取最多四张图合成一个模型输入。
 *
 * @author CYLJ126 ≧◔◡◔≦
 * @since 2026/12/3 18:00 ✾
 */
final class AiAnimationStoryboard {
    private static final int TILE = 512;
    private static final int LABEL = 24;

    private AiAnimationStoryboard() {
    }

    static BufferedImage compose(ImageReader reader, int width, int height, int background, List<Frame> frames,
                                 int orientation) throws IOException {
        int count = Math.min(4, frames.size());
        if (count < 2) {
            throw AiUploadFailure.invalid();
        }
        BufferedImage sheet = new BufferedImage(2 * TILE, ((count + 1) / 2) * (TILE + LABEL), BufferedImage.TYPE_INT_RGB);
        BufferedImage canvas = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        Graphics2D sheetGraphics = sheet.createGraphics();
        Graphics2D canvasGraphics = canvas.createGraphics();
        try {
            sheetGraphics.setColor(Color.WHITE);
            sheetGraphics.fillRect(0, 0, sheet.getWidth(), sheet.getHeight());
            sheetGraphics.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 16));
            sheetGraphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            replace(canvasGraphics, background, 0, 0, width, height);
            int selected = 0;
            for (int index = 0; index < frames.size(); index++) {
                if (Thread.currentThread().isInterrupted()) {
                    throw AiUploadFailure.storage();
                }
                Frame frame = frames.get(index);
                BufferedImage patch = reader.read(index);
                if (patch.getWidth() != frame.width || patch.getHeight() != frame.height) {
                    patch.flush();
                    throw AiUploadFailure.invalid();
                }
                int[] previous = frame.disposal == 3
                        ? canvas.getRGB(frame.x, frame.y, frame.width, frame.height, null, 0, frame.width) : null;
                canvasGraphics.setComposite(frame.blend ? AlphaComposite.SrcOver : AlphaComposite.Src);
                canvasGraphics.drawImage(patch, frame.x, frame.y, null);
                patch.flush();
                if (selected < count && index == selected * (frames.size() - 1) / (count - 1)) {
                    drawFrame(sheetGraphics, canvas, orientation, selected, index + 1, frames.size());
                    selected++;
                }
                if (frame.disposal == 2) {
                    replace(canvasGraphics, frame.background, frame.x, frame.y, frame.width, frame.height);
                } else if (previous != null) {
                    canvas.setRGB(frame.x, frame.y, frame.width, frame.height, previous, 0, frame.width);
                }
            }
            return sheet;
        } finally {
            sheetGraphics.dispose();
            canvasGraphics.dispose();
            canvas.flush();
        }
    }

    private static void drawFrame(Graphics2D graphics, BufferedImage canvas, int orientation, int slot, int number, int total) {
        BufferedImage oriented = AiImageDecoder.orient(canvas, orientation);
        int x = slot % 2 * TILE;
        int y = slot / 2 * (TILE + LABEL);
        double scale = (double) TILE / Math.max(oriented.getWidth(), oriented.getHeight());
        int width = Math.max(1, (int) Math.round(oriented.getWidth() * scale));
        int height = Math.max(1, (int) Math.round(oriented.getHeight() * scale));
        graphics.setColor(Color.DARK_GRAY);
        graphics.drawString("Frame " + number + " / " + total, x + 12, y + 17);
        graphics.drawImage(oriented, x + (TILE - width) / 2, y + LABEL + (TILE - height) / 2, width, height, null);
        if (oriented != canvas) {
            oriented.flush();
        }
    }

    private static void replace(Graphics2D graphics, int background, int x, int y, int width, int height) {
        graphics.setComposite(AlphaComposite.Src);
        graphics.setColor(new Color(background, true));
        graphics.fillRect(x, y, width, height);
    }

    /**
     * 容器中的图块位置、覆盖规则以及绘制后的还原方式。
     *
     * @author CYLJ126 ≧◔◡◔≦
     * @since 2026/12/3 18:00 ✾
     */
    record Frame(int x, int y, int width, int height, int disposal, boolean blend, int background) { }
}
