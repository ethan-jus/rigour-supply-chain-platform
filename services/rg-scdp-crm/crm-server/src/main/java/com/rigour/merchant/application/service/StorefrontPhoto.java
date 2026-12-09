package com.rigour.merchant.application.service;

import com.rigour.shared.core.exception.RequestValidationException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;

public record StorefrontPhoto(String mediaType, byte[] bytes) {
    public static final int MAX_BYTES = 16 * 1024 * 1024 - 1;

    public static StorefrontPhoto fromUpload(byte[] bytes) {
        if (bytes.length == 0 || bytes.length > MAX_BYTES)
            throw new RequestValidationException("请选择非空且小于 16 MB 的门头照片");
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) throw new RequestValidationException("请选择 JPEG 或 PNG 门头照片");
            var reader = readers.next();
            try {
                String type = switch (reader.getFormatName().toLowerCase(java.util.Locale.ROOT)) {
                    case "jpeg", "jpg" -> "image/jpeg";
                    case "png" -> "image/png";
                    default -> throw new RequestValidationException("请选择 JPEG 或 PNG 门头照片");
                };
                reader.setInput(input);
                if ((long) reader.getWidth(0) * reader.getHeight(0) > 32_000_000)
                    throw new RequestValidationException("图片尺寸过大，请压缩后重试");
                reader.read(0).flush();
                return new StorefrontPhoto(type, bytes);
            } finally {
                reader.dispose();
            }
        } catch (IOException e) {
            throw new RequestValidationException("门头照片损坏，请重新选择");
        }
    }
}
