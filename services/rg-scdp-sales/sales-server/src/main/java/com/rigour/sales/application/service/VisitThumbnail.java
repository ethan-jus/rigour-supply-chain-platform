package com.rigour.sales.application.service;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

/** Subsample during decode, before creating a full raster. Letterbox to the actual cell aspect. */
final class VisitThumbnail {
    private VisitThumbnail() {}

    static byte[] render(byte[] source) throws IOException {
        try (var stream = new MemoryCacheImageInputStream(new ByteArrayInputStream(source))) {
            var readers = ImageIO.getImageReaders(stream);
            if (!readers.hasNext()) throw new IOException("无法识别照片");
            var reader = readers.next();
            try {
                reader.setInput(stream, true, true);
                int w = reader.getWidth(0), h = reader.getHeight(0);
                if (w <= 0 || h <= 0 || (long) w * h > 48_000_000L)
                    throw new IOException("图片像素超过限制");
                int step = Math.max(1, Math.max(w / 360, h / 240));
                var options = reader.getDefaultReadParam();
                options.setSourceSubsampling(step, step, 0, 0);
                BufferedImage image = reader.read(0, options);
                var dest = new BufferedImage(300, 200, BufferedImage.TYPE_INT_RGB);
                Graphics2D g = dest.createGraphics();
                try {
                    g.setColor(Color.WHITE);
                    g.fillRect(0, 0, 300, 200);
                    g.setRenderingHint(
                            RenderingHints.KEY_INTERPOLATION,
                            RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                    double scale = Math.min(300d / image.getWidth(), 200d / image.getHeight());
                    int x = Math.max(1, (int) (image.getWidth() * scale)),
                            y = Math.max(1, (int) (image.getHeight() * scale));
                    g.drawImage(image, (300 - x) / 2, (200 - y) / 2, x, y, null);
                } finally {
                    g.dispose();
                    image.flush();
                }
                var bytes = new ByteArrayOutputStream();
                if (!ImageIO.write(dest, "jpeg", bytes)) throw new IOException("缩略图编码失败");
                dest.flush();
                return bytes.toByteArray();
            } finally {
                reader.dispose();
            }
        }
    }
}
